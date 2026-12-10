# LoveShop — notes for Claude Code

## Состав торговцев (подтверждено владельцем, 2026-12-07)

Скупщик (Buyer), барахолка (Seller) и аукционист (Auctioneer) давно убраны. Сейчас: комиссионер, странник, потерянные грузы,
караванщик (плюс банкир, военный торговец, феодал). Типы NPC — `LoveShopsAdminCommand.NPC_TYPES`.

- Старые запросы владельца (авто-аукцион для редких предметов, снижение цен скупщика, приём лучших напитков LoveBrew в аукцион) относились
  к убранному дизайну и НЕ актуальны: не искать `BuyerManager`/`AuctionManager`, не править `prices-config` ради скупщика.
- `buyer_prices_history` только читается (`PriceCalculator#getPenaltyPercent`, `getSubmissionHistory`), писателя нет, штраф всегда 0.
  `calculateBuyPrice` доступен только через `LoveShopsAPI`.

## Lessons (bug audit 2026-12-07)

- **`Location#getBlock()` in an unloaded chunk loads the chunk synchronously.** Periodic loops over trade points (sign upkeep in
  `StallNpcService`) must check `World#isChunkLoaded` first; the next pass after the chunk loads does the work. One-off admin removals
  (`removeSignAt`) may still load the chunk on purpose.
- Do not plan a cache for a query before checking that the data is ever written: the penalty table has no writer.
- **Карта кулдаунов без вытеснения растёт с аптаймом.** `HeadSaleManager.lastSold` при старте читает только записи внутри кулдауна, но в работе только добавляла; теперь просроченные удаляются при превышении 512.
- **Документация отстаёт от кода молча.** README описывал скупщика/аукциониста, которых в исходниках уже нет; заметка в CLAUDE.md тоже. Перед работой по описанию сверять с `ls managers/` и `grep`.
- **Заметка «запланировано» без даты и проверки превращается в ложный план.** Эта же заметка отправила меня искать скупщика, которого владелец убрал давно.
  Перед работой по такой заметке сверять с кодом и спрашивать владельца, актуальна ли она.
- **Bypass (`LoveCore.bypassing`, 2026-12-10) в LoveShop**: снят только кулдаун продажи голов Страннику (`HeadSaleManager#forViewer`); продажа под bypass не пишет
  метку в `lastSold`/БД, иначе тест админа продлевал бы паузу для всех. Комиссия банкира и налог комиссионера - цены-налоги, не трогаем. Лимит лотов
  комиссионера (`commission.max-lots-per-player`) НЕ снят: кнопка «Ваш лот» в `CommissionAgentGui` заменяет «Выставить лот», без правки меню лимит недостижим.
