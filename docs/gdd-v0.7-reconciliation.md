# GDD v0.8: контракт и состояние реализации

Актуализировано **17.11.2026**. Цель — Hytale 0.7.7 / Java 25.
Игровые задачи — в [плане](implementation-plan.md). Технические статусы и проверки — в [бэклоге](technical-backlog.md).

## Источники контракта

| Источник | Назначение |
| --- | --- |
| [RU](../specs/Genesis_GDD_RU_v0.8.md), [EN](../specs/Genesis_GDD_EN_v0.8.md) | §§1–25: игровой/технический контракт и приёмка |
| [Gene Schema v2](../specs/Genesis_GDD_v0.7_Gene_Schema_v2.json) | 23 общих гена, семейные, HERITAGE, варианты/ID |
| [Hybrid Graph v1](../specs/Genesis_v0.7_Stage_02_Initial_Hybrid_Graph_v1.json) | 4×7 форм, 112 уникальных пар, исторический union roots |
| [Expression Rules v2](../specs/Genesis_v0.7_Stage_10_Expression_Rules_v2.json) | Полные pairRules, founder weights, статы, utility, effective форма |
| [Morphology Set v2](../specs/Genesis_GDD_v0.7_Morphology_Set_v2.json) | Семейные rig, 14 слотов, три возраста, явные bindings |
| [Content Catalog v1](../specs/Genesis_GDD_v0.8_Content_Catalog_v1.json) | 28 форм, 21 мутация, 7 ролей, 5 заклинаний, 8 заданий |
| [Server Config](../specs/Genesis_GDD_v0.8_Server_Config.json) | Единый источник стартовых серверных значений |

| [Gameplay Rules](../specs/Genesis_GDD_v0.8_Gameplay_Rules.json) | Нормативные действия, формулы, расходы, сигналы, условия/порядок выполнения |

GDD v0.8 сохраняет генетические версии 2/2/2 и graph 1. Текущий пакет —
семь JSON; подробные §§13–25/rules приоритетнее кратких разделов. Ниже готовность
старого Core отделена от ещё не выполненного перехода runtime на v0.8.
[Аудит перехода и проверки](plan-v0.8-audit.md).

## Реализованные части и границы

| Область | Контракт | Ограничение |
| --- | --- | --- |
| Геном и наследование | [v2/HERITAGE](stage-1-v07-genome.md) | 26/27/27/28 пар; старый 12-локусный прототип несовместим |
| Каталоги и config | [Loader/snapshots](stage-1-v07-runtime-config.md), [валидатор](stage-1-v07-catalog-validation.md) | Семь текущих JSON, typed config/pin/order и immutable rules source; taming definitions исполняются чистым resolver-ом, прочие игровые rules ещё TODO |
| Формы и потенциал | [Граф](stage-1-v07-forms.md), [расчёты](stage-1-v07-phenotype.md) | Historical union roots отдельно от effective HERITAGE; реальные bindings ещё нужны |
| Разведение и мутации | [Replay](stage-1-v07-breeding-workflow.md), [полный workflow](stage-1-v07-mutations.md) | Conceived/CAS-предложение без durable commit; порядок §17 исполняется v3, старый replay v2 сохранён |
| Wild и пассивы | [Кандидаты](stage-1-v07-wild-candidates.md), [выбор пассивов](stage-1-v07-signature-passives.md) | Игровая политика частот/affinity и машинные эффекты ещё не определены |
| Код и знания | [GEN1](stage-1-v07-genesis-code.md), [паспорт/доступ](stage-1-v07-knowledge.md) | SQLite хранит знания каждого игрока. Игровое действие анализа и проверка прав перед выдачей ещё открыты |
| Приручение | [Чистый resolver](stage-1-v08-taming.md) | Cue/ход/авто/прерывание проверены; [SQLite candidate/session и resume с новым admission](stage-2a-taming-resume.md) и [retry INTERRUPTED](stage-2a-taming-retry.md) готовы; native права/тревога/корм/реальный adopt/reset ещё TODO |
| NPC/AI | [Матрица видов](stage-0-v07-species-probes.md), [контакт и обычный сброс поведения](stage-0-v07-taming-contact.md) | Frozen Fox/оба wolf fixture и диагностический checkpoint schema 12; active нормальный контакт/reset трёх профилей PASS; [world-spawn ledger/reload и Player preflight](stage-0-v08-native-wild-player.md) PASS; [версии встроенных прав и внешний review](stage-0-v08-control-authority.md#внешнее-покрытие-и-версия-прав) PASS; [версия живого NPC](stage-0-v08-control-authority.md#версия-живого-npc) PASS; реальное покрытие, binding/Ready и игровой допуск TODO |

Старые canids_draft@1/@2, бинарный GEN1 и frailty/soft/strict не являются контрактом
v0.8. Генетическая v1/migration provider не поддерживаются. Старые ID/байты
нельзя переосмысливать как v2. D01 принят 16.10.2026 на 0.7.2 и не сертифицирует
новые family/age bindings. Store, игровые приручение/Искры/рост/summon/death,
роли/способности и стабильный Public API ещё требуют реализации.

## Исправленная несогласованность HORN_FORM

**V07-01 — DONE 25.10.2026 по прямому поручению пользователя.** Схема генов,
morphology, контент и семейный раздел expression rules предусматривали HORN_FORM
у Бегунов и Тяжеловесов, а `genes.HORN_FORM.families` — только у Тяжеловесов.
Бегуны добавлены; связанный expression fingerprint в Server Config обновлён.
Python-валидатор и Java-loader принимают исходный пакет и отклоняют регрессию
даже с пересчитанным хешем. Старый expression pin в операторском config требует
явного обновления; ошибочный файл не перезаписывается.

Source fingerprints используют наблюдённое compact/sorted JSON представление;
это отдельный контракт от RFC8785/JCS payload GEN1. JSON с `vanillaRoleId=null`
и `assetIntegrationValidatedInHytale=false` не доказывают поддержку NPC/ассетов.

Проверка **17.11.2026**: `verifyDevelopment` PASS — 705 JUnit / 39 Python
валидатора / 25 reference, без ошибок/пропусков. Reference-suite проверяет staged
пакет с воспроизводимым ZIP, не требует архив в исходных specs.
[Контракт загрузки/replay v0.8](stage-1-v08-package.md). Полная игровая приёмка
v0.8 открыта; ограниченный [серверный сценарий](stage-0-v08-active-contact-reset.md) проверен, реальный Player/клиент не проверены.

## Отклонение от §15: число ходов и подача корма

**03.12.2026 по прямому поручению пользователя.** Исходные GDD/JSON не менялись; реализация
расходится с §15 так:

- **Лимит зависит от вида.** В клиентских сессиях 03.12.2026 три попытки подряд закрылись
  на шестом ходу с доверием 96 / 79 / 45 и тревогой 0 / 23 / 48, хотя зверь был спокоен.
  Для новых попыток установлен предварительный лимит: Fox — 8, Wolf_Black — 6.
  Для этих видов он заменяет общий `taming.maxContactRounds`, остальные параметры
  сохраняются из конфигурации. Правило резолвера прежнее: после лимита без успеха —
  неудача. При повторном присоединении и retry после прерывания используются
  сохранённые правила сессии. При смене игрока в текущем контакте новая сессия
  использует условия этого контакта. Баланс требует проверки.
- **Корм подаётся клавишей взаимодействия (F по умолчанию)** с подходящим кормом в руке.
  `OfferFoodInteraction` показывает ванильную подсказку NPC, перехватывает цепочку `*UseNPC`
  и выполняет ход `offer_food` с тем же списанием корма. Эмоция `Genesis_Tame_Offer_Food`
  удалена из колеса. Пять секунд с кормом вблизи могут спровоцировать зверя до
  начала контакта. В открытом контакте зверь сохраняет фокус на игроке, а удар
  или поедание подходящего корма прерывает попытку.
- **Эмоциональная отдача.** После записанного хода зверь показывает ванильную эмоцию:
  сердечки на подходящее действие, вопросики на допустимое, тревогу на неверное.
  При первом интересе к корму он показывает вопросики.

Клиентская приёмка итоговой сборки 0.7.7 включает списание по F, реакции, колесо
и седьмой ход лисицы. Результаты проверок — в [техническом бэклоге](technical-backlog.md).
