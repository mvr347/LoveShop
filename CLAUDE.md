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
  комиссионера (`commission.max-lots-per-player`) СНЯТ под bypass по решению владельца (2026-12-11): проверки в `CommissionManager#createLot` и `CommissionAgentGui#startListing`.
  Кнопка слота 51 при наличии лота остаётся «Ваш лот» (снять), поэтому второй и следующие лоты выставляются перетаскиванием предмета или Shift-кликом; в меню второй кнопки нет, это сознательно.
  Не проверено на живом сервере.
- **Потерянные грузы: взвешенный лут (2026-12-10).** `LootSelector` (чистый, с тестом): вес + редкость (`caravan.lost.rarity-weights`), множитель качества трогает только rare/epic, чтобы не разбавлять обычное;
  старые строки без `weight`/`rarity` читаются как common с прежним `chance`. Предметы соседних плагинов - строка `item: "lovebrew:<рецепт>:<звёзды>"` и т.п. через `ExternalItems` (рефлексия): нет плагина/рецепта - строка пропускается, причина в логе один раз.
  **Грабля:** я закодил `createRecipeScroll` в API LoveBrew, которого там нет (свиток делает `RecipeShopItem.createRecipeScroll(Recipe, id)`), - сверять метод с кодом соседа, а не с планом. Зелье адаптации теперь `lovebrew:adaptation_elixir[_ii]:<звёзды>`.
  Утверждение «редкая находка в трети открытий» было непроверенным и удалено из конфига: цифры в комментариях - только измеренные.
- **Напитки в потерянных грузах — только ступени `basic` и `good` (владелец, 2026-12-11)**, `secret` в лут не кладём. Сейчас: `honey_beer`, `melon_cider` (basic) и `pumpkin_ale`,
  `spiced_cider`, `sparkling_wine`, `flower_mead` (good). Ступень рецепта смотреть в `lovebrew/recipes.yml` (`tier:`), а не угадывать по названию.
