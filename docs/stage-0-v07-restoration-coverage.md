# 0A: что осталось для безопасного приручения Wolf/Fox

**Актуализировано 16.11.2026; текущая платформа 0.7.7.** Уточнение пользователя
от 28.10.2026: во время [контакта](stage-0-v07-taming-contact.md) внимание на
игроке, после неудачи/прерывания/ошибки — обычное поведение того же животного.
Требования десяти доменов на пяти границах и семантика сохранности —
[контракт v2](stage-0-v07-restoration-contract.md).

Нормальный [active native цикл трёх профилей](stage-0-v08-active-contact-reset.md)
проверен в изолированном мире; реестр/Before реализованы, игровые
источники/версии, сохранения и полная квалификация открыты.
[Переход 0.7.7](hytale-0.7.7.md); 0A IN_PROGRESS, D13 OPEN, Native Ready не выдан.

## Статус покрытия доменов

| Домен | Уже проверено | Что осталось |
| --- | --- | --- |
| IDENTITY | Frozen Fox/оба Wolf: UUID/marker/restart/native section UNLOAD-LOAD и cleanup disk readback PASS на 0.7.7 | Связь с постоянной записью/кандидатом, авторитетные revision/epoch, отсутствие дубликата после сбоя |
| LIFE_STATE | Текущие HP/Oxygen и stats на active Holder/Ref; HP не меняется на границе, normal regen отдельно | Damage/death, реальные возраст/XP/прогресс, опасная среда и сбои |
| CONTROL_AND_PROVENANCE | Trusted registry/CAS/epoch, diagnostic provenance/controller, native actor/permission collector, async Before и read-only отказы на 0.7.7 | Vanilla wild/external backend, полные native subject/permission revisions, настоящий Player и durable commit |
| APPEARANCE_AND_PHYSICS | Модель/масштаб/transform и сравнение fixture | Поддержанная обычная Role/model/rig и отсутствие нежелательных физических изменений при reset |
| INVENTORY | Изменённое во время active контакта содержимое hotbar сохраняется; остальные inventory BSON сравниваются | Реальный груз/переносы, конкурентные действия и сбои |
| ATTRIBUTES_AND_MODIFIERS | Active stats и независимый static modifier сохраняются | Реальные временные/чужие buffs, их deadlines и stacking |
| BEHAVIOUR | Обычный active reset трёх профилей, Watch на NPC-якорь, возврат движения, canary/два канала эффектов | Реальный Player, pending attacks/прочие эффекты, active failures/reload/crash; точная память AI не нужна |
| TIMERS | Дополнительная диагностика native таймеров | Сохранность игровых deadlines/cooldown/ограничений; AI-local часы разрешено сбрасывать в BEHAVIOUR |
| SUBSCRIPTIONS | Лабораторная проверка delay registrations | Завершение собственных временных подписок и сохранность необходимых/чужих, без повторных эффектов |
| FOREIGN_STATE | Active независимый codec-payload и modifier, неизвестные BSON-компоненты не исключаются | Реальные другие моды и runtime-only данные/подписки; неизвестное не разрешает удаление |

Пустой домен требует подтверждения для конкретного binding; перечислять каждое
временное поле движка не требуется.

## Роль прежнего стенда

NativeAiCheckpoint schema 12 (архив: `docs/.local/stage-0-v07-binding-context.md`)
и NativeParameterPinsTest проверяют выбранные таймеры, переходы, flags/очереди,
delays, motion wrappers, randomized, контекст и параметры. Frozen
Fox/Wolf_Black/Wolf_White прошли обычный возврат и два отказа add с
восстановлением выбранной памяти и равенством сериализованного baseline.

Непокрытая память (Wander/MoveAway/MaintainDistance, Instruction flow/combat,
цели/векторы/очереди) больше не образует обязательного codec-списка для
приручения; инвентарь остаётся диагностикой. При обнаружении конкретной потери
жизненных/чужих данных или позднего эффекта исправляется она; точное прежнее
продолжение AI не критерий. Source rebuild — lab-only; упрощение требования к AI не выдаёт допуск и не
отменяет права/целостность данных.

## Ближайший порядок

1. Квалифицировать vanilla wild/external backend и полные native subject/
   permission revisions, проверить реального Player и игровой резерв; при
   неизвестном — отказ.
2. Проверить каналы effects/физических импульсов/чужих timers и данные на
   active damage/death, отказах Holder/Ref add и unload/reload/crash.
3. Связать готовый чистый resolver v0.8 с долговечной сессией/предметами/
   знаниями, operationId/CAS/outbox/reconciliation 2A; не связывать допуск
   с marker.
4. Подключить игровой путь 2B и клиентскую проверку. Нормальный headless lab
   PASS не выдаёт Native Ready и не включает вид в taming автоматически.

Используемые Role/rig/API и сохранность остальных доменов проверить на текущей
0.7.7.
