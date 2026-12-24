<p align="center">
  <img src="docs/images/banner-ru.png" alt="Bastion — серверный комплекс защиты для Minecraft Fabric 1.21.11">
</p>

<p align="center">
  <img alt="Minecraft 1.21.11" src="https://img.shields.io/badge/Minecraft-1.21.11-10b981">
  <img alt="Клиенты 1.21.1–26.3 через ViaVersion" src="https://img.shields.io/badge/клиенты-1.21.1%E2%80%9326.3%20через%20ViaVersion-06b6d4">
  <img alt="Fabric" src="https://img.shields.io/badge/loader-Fabric-DBD0B4">
  <img alt="Java 21" src="https://img.shields.io/badge/Java-21-f59e0b">
  <img alt="Лицензия: PolyForm Noncommercial 1.0.0" src="https://img.shields.io/badge/лицензия-PolyForm%20Noncommercial%201.0.0-475569">
</p>

<p align="center"><a href="README.md">English</a> · <b>Русский</b></p>

**Bastion** — три независимых серверных мода для offline-серверов на Fabric (`1.21.11`): авторизация (`BastionAuth 2.0.0`), приваты (`BastionClaims 1.21.0`) и античит (`BastionAC 4.4`). Игроки заходят с обычного клиента (версии `1.21.1–26.3` работают через ViaVersion и ViaBackwards), ставить ничего не нужно.

<p align="center"><img src="docs/images/modules-ru.png" alt="BastionAuth 2.0, BastionClaims 1.21, BastionAC 4.4"></p>

## Сравнение и замеры (`BastionAC 4.4`)

Все живые прогоны выполнены на сервере с привязкой к **2 ядрам CPU**, 2 ГБ кучи, плоский мир, чистый конфиг и сброс мира/банов перед каждым запуском. Подробная методика и таблицы: [`BastionAC/BENCHMARK.ru.md`](BastionAC/BENCHMARK.ru.md) и [`BastionAC/ARGUS-LAB.ru.md`](BastionAC/ARGUS-LAB.ru.md).

### Матрица детектов вживую (16 изолированных ботов: 4 честных + 12 типов читов, 120 с)

| Сборка | MSPT ср. | P95 | P99 | CPU (1 ядро) | Ложные | Поймано live | Аргус (S/G) |
|---|---:|---:|---:|---:|---:|---:|---:|
| BastionAC `4.4` (build.1) | 23,20 мс | 26,57 мс | 115,40 мс | 70,5% | 0/4 (0%) | 8/12 (66,7%) | — |
| Grim `2.3.74` | 24,07 мс | 28,84 мс | 149,71 мс | 71,7% | 0/4 (0%) | 7/12 (58,3%) | — |
| **BastionAC `4.4` (build.4)** | **27,60 мс** | **37,52 мс** | **57,47 мс** | **102,1%** | **0/4 (0%)** | **12/12 (100%)** | **10/12** |

- Хвост **`P99`** ниже на **50,2%** относительно build.1 (`115,40 → 57,47 мс`) и на **61,6%** относительно Grim (`149,71 → 57,47 мс`).
- Мягкий рич (`~3,25` бл. по неподвижному мобу) в пределах лаг-буфера не дал live-флага `reach`; в матрице бот был отмечен обновлённым периодическим `RhythmTracker` (`autoclick`), тогда как явный рич (`~3,85` бл.) получил и live `reach`, и `GUILTY (1,0000)` от Аргуса.

### Офлайн-модель Аргуса (`4.2 → 4.4`, два независимых синтетических мира)

| Метрика | `4.2` | `4.4` (`lab-4.4`) | Изменение |
|---|---:|---:|---:|
| Тревоги `ordinary` (`n = 1 536`) | 1 358 | **1 463** | +105 |
| Тревоги `TOGGLER` (`n = 192`) | 65 | **156** | +91 |
| `AIM_ASSIST` (`n = 48`) | 6 | **35** | ×5,8 |
| `AUTOCLICKER` (`n = 48`, только алерт) | 16 | **46** | ×2,9 |
| `REACH` (`n = 48`) | 28 | **43** | +15 |
| Отрицательный контроль (`n = 1 192`) | 0 FP | **0 FP** | макс. балл `0,226` |
| Среднее `Analysis.run` (`50` сессий, `4,73 млн` записей) | 123,37 мс | **47,87 мс** | **−61,2%** |

### Нагрузка на CPU (честные боты, 2 ядра)

- **50 честных игроков, `vd=4`, 3 ротации (база `4.0`):** чистый сервер `41,6 мс` (`101,9%` одного ядра), BastionAC `40,1 мс` (`+5,8%`), Grim `40,2 мс` (`+6,3%`). В кластере 32 блока: BastionAC `17,6 мс` против `24,5 мс` у Grim.
- **40 честных игроков, `vd=8`, `sd=6` (`4.4` build.4 с адаптивным `CommonPing`):** `54,01 мс` (`0/40` FP) против `43,28 мс` на чистом сервере и `45,97 мс` у Grim. Более частые пинги дают +~8–10 мс на плотной 2-ядерной нагрузке, но быстрее ловят короткий PingSpoof и Blink.

## Модули

| Мод | Версия | Возможности |
|---|---|---|
| [**BastionAuth**](BastionAuth) | `2.0.0` | Авторизация для offline-серверов: Argon2id + серверный «перец» HMAC-SHA256, `/reg <пароль>` в один аргумент, пакетный файрвол и заморозка прав до входа, спектатор-лимбо, 4-уровневый AntiBot (`GuiCaptcha` / виртуальная `MapCaptcha`), двухоконный лимитер регистраций (`2/10 мин`, `3/60 мин`), 2FA (TOTP) на карте, кодовое слово, баны по IP и полная история адресов, **поиск твинков v2** (`GcdFingerprint`, `LinkScorerV2`, `SessionHandovers`). |
| [**BastionClaims**](BastionClaims) | `1.21.0` | Автономные приваты на серверных миксинах: вёдра, жидкости, поршни, воронки, раздатчики, крафтеры, взрывы, огонь, снаряды, падающие блоки, мобы-грифферы (включая эндерменов), тихони, медные големы, порталы, удочки, скалк. 2D во всю высоту по умолчанию (3D в «Дополнительно»), до 8 зон с `resize`, роли, флаг `mobspawn`, зона спавна, команды на русском/английском и операторский WorldEdit с отменой. |
| [**BastionAC**](BastionAC) | `4.4` | 42 живые проверки (физика элитр, импульсы заряда ветра/взрывов, PvE `HitboxHistory.trackMob`, адаптивный `CommonPing` с кольцевым буфером на 8 in-flight пингов, универсальный периодический `RhythmTracker`), сигнатуры Meteor/Wurst, **InfoShield** (руды, дальние/закопанные хранилища, игроки и предметы за стенами), **Argus `lab-4.4`** (`98` признаков + `sig`, фоновый воркер с паузой под нагрузкой), телеметрия v2 и приватный **3D-повтор** (`/bac replay`). |

Жёстких зависимостей между модами нет. Если они стоят вместе, связь идёт через мягкие мосты на рефлексии:

- `BastionAuth → BastionAC`: реестр связей аккаунтов (`noteLinkedAccount`) и предупреждение о выходе из лимбо (`expectServerMove`).
- `BastionAC → BastionAuth`: проверка заморозки до входа, бренд клиента из фазы конфигурации и чтение/решения по связям из `/bac`.
- `BastionClaims → BastionAuth`: проверка кодового слова перед удалением или передачей привата (отказ при недоступности моста).
- `BastionClaims`: предоставляет независимый API `ClaimApi` для внешних модов.

```mermaid
flowchart LR
    C([Обычный клиент]) --> FW
    subgraph Auth [BastionAuth 2.0.0]
        FW[Пакетный файрвол] --> LG[Argon2id + перец · 2FA · AntiBot]
        LG --> LK[(Реестр связей v2)]
    end
    LG -->|вошёл| W((Мир))
    W --> AC
    subgraph AC [BastionAC 4.4]
        CH[42 проверки] --> VL[Буферы и VL] --> ACT[Алерт · откат · кик · бан]
        CH --> TL[(Телеметрия v2)]
        VL --> AR[Argus lab-4.4]
        TL --> AR
    end
    W --> CL
    subgraph CL [BastionClaims 1.21.0]
        MX[Серверные миксины] --> CF[Приваты · флаги · роли]
    end
    LK -. проверка связей .-> ACT
```

## Политика публикаций с 1 января

Начиная с **1 января** публичные версии Bastion на GitHub будут постепенно урезаться по части серверных проверок/функций и точности моделей из соображений безопасности. Обновления станут выходить реже и с увеличенной задержкой.

По вопросам установки полной версии античита или использования на коммерческих серверах пишите автору: [@dhehdjebejen-beep](https://github.com/dhehdjebejen-beep).

## Сборка и тесты

Каждый мод — отдельный Gradle-проект, требуется **JDK 21**:

```bash
cd BastionAC        # или BastionAuth / BastionClaims
./gradlew build     # → build/libs/<мод>-<версия>+build.<N>.jar
./gradlew test
```

Всего юнит-тестов: **982** (`730` в `BastionAC`, `166` в `BastionAuth`, `86` в `BastionClaims`). Готовые jar кладутся в `mods/` рядом с [Fabric API](https://modrinth.com/mod/fabric-api). Язык в игре переключается на лету: `/bac lang`, `/auth lang`, `/claims lang` (`ru` / `en`).

## Документация

- [`BastionAC/README.md`](BastionAC/README.md) · [`README.ru.md`](BastionAC/README.ru.md) · [`DETAILS.ru.md`](BastionAC/DETAILS.ru.md) · [`ARCHIVE-PRE-4.0.ru.md`](BastionAC/ARCHIVE-PRE-4.0.ru.md)
- [`BastionAC/BENCHMARK.ru.md`](BastionAC/BENCHMARK.ru.md) · [`ARGUS-LAB.ru.md`](BastionAC/ARGUS-LAB.ru.md)
- [`BastionAuth/README.md`](BastionAuth/README.md) · [`README.ru.md`](BastionAuth/README.ru.md) · [`DETAILS.ru.md`](BastionAuth/DETAILS.ru.md)
- [`BastionClaims/README.md`](BastionClaims/README.md) · [`README.ru.md`](BastionClaims/README.ru.md) · [`DETAILS.ru.md`](BastionClaims/DETAILS.ru.md)

## Лицензия

[PolyForm Noncommercial 1.0.0](LICENSE). Некоммерческое использование, форки и распространение разрешены при сохранении текста лицензии и строки `Required Notice`. Коммерческое использование (продажа модов/форков или запуск на монетизируемом сервере) запрещено без отдельных условий с автором.

## Автор

[@dhehdjebejen-beep](https://github.com/dhehdjebejen-beep)
