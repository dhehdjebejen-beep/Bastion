# История изменений BastionClaims

## 13 декабря 2026 года — 1.21.0

- Перехваты взрывов, падения блоков, огня, лавы и молний теперь совместимы с другими обёртками тех же вызовов. Аналогично обновлены проверки для мобов, снарядов и скалка. «Ледоход» очищает временное состояние и при исключении.
- `/приват` и `/claim` открывают одно главное меню. `/топор` выдаёт инструмент, `/приват помощь` объясняет создание привата во всю высоту. Добавлены русские названия команд, ролей, прав и флагов, обновлены меню и сообщения. Прежние команды сохранены.
- В заголовке списка приватов имя владельца показано тёмно-серым цветом для уверенного контраста на светлом фоне.
- Оператор может прочитать краткую историю командой `/приват изменения` или `/claim changelog`. В чат выводится пять строк.

### Затронутые файлы

Пути к основному коду указаны относительно `src/main/java/dev/bastionclaims/`.

| Область | Файлы |
|---|---|
| Доступ и события | `core/ClaimEvents.java`, `core/ProtectionService.java` |
| Команды | `command/ClaimCommands.java`, `command/ClaimAdminCommands.java`, `command/CommandAliases.java`, `command/WorldEditCommands.java` |
| Настройки, меню и подсказки | `BastionClaims.java`, `config/ClaimConfig.java`, `gui/ClaimMenu.java`, `util/Lang.java`, `util/Worlds.java`, `wand/ClaimWand.java` |
| Сообщения и диагностика | `core/AuthBridge.java`, `core/BlockNames.java`, `core/ClaimManager.java`, `core/ClaimService.java`, `core/PlayerExpansions.java`, `core/WorldEdit.java` |
| Защита территории | `mixin/ExplosionImplMixin.java`, `mixin/FallingBlockMixin.java`, `mixin/FireBlockMixin.java`, `mixin/LavaFireMixin.java`, `mixin/LightningMixin.java`, `mixin/FrostWalkerMixin.java` |
| Остальные перехваты | `mixin/MobGriefMixins.java`, `mixin/ProjectileBlockHitMixin.java`, `mixin/SculkSpreadMixins.java`, `mixin/SmallFireballMixin.java` |

От корня мода также изменены следующие файлы:

- Ресурсы — `src/main/resources/bastionclaims/lang/en.json`, `src/main/resources/fabric.mod.json`.
- Тесты — `src/test/java/dev/bastionclaims/core/Phase2FeaturesTest.java`, `src/test/java/dev/bastionclaims/config/ClaimConfigTest.java`.
- Сборка и документация — `build.number`, `README.ru.md`, `CHANGELOG.md`.

## Предыдущие выпуски

История собрана по журналу Git для `BastionClaims` и разделу «История версий» в `DETAILS.ru.md`.

| Дата | Версия | Изменения | Записи Git |
|---|---|---|---|
| 2 ноября — 9 декабря 2026 года | 1.21.0 | Добавлены выбор языка, защита спавна, доступные владельцу флаги и изменение границ. Уточнены защита от огня и эндерменов, сохранение данных и документация. | `920a72e`, `6223aff`, `1b464a1`, `5003129` |
| 21 октября 2026 года | 1.20.0+build.2 | Расширена защита от переноса вещей через границу привата механизмами, тихонями и медными големами. Добавлены проверки порталов. | `d7cd53d` |
| 14 октября 2026 года | 1.19.1 | Закрыты вытягивание сущностей удочкой и распространение скалка извне. | `afb30d0` |
| 14 октября 2026 года | 1.19.0 | Расширена защита построек и сущностей от мобов и воздействий с соседних участков. | `1d63b89` |
| 12 октября 2026 года | 1.18.0 | Пересмотрены лимиты приватов в зависимости от наигранного времени. | `0a41d31` |
| 28 сентября 2026 года | 1.17.4 | Отмена действий редактора восстанавливает содержимое контейнеров. | `207a74e` |
