# 0A: что осталось для безопасного приручения Wolf/Fox

**Актуализировано 16.11.2026; текущая платформа 0.7.7.** Приёмка следует уточнению пользователя от 28.10.2026.
[Контракт v2](stage-0-v07-restoration-contract.md) допускает проверенный обычный
сброс AI. Во время [контакта](stage-0-v07-taming-contact.md) внимание на игроке;
после завершённой неудачи/прерывания/ошибки — обычное поведение того же животного.
Точный старый путь, цель, текущая инструкция и внутренние часы AI не восстанавливаются.

Политика ядра это разрешает; нормальный [active native цикл трёх профилей](stage-0-v08-active-contact-reset.md)
проверен в изолированном мире. Реестр источников и Before реализованы; игровые native/external источники/версии,
сохранения и полная квалификация ещё открыты. [Переход 0.7.7](hytale-0.7.7.md). 0A IN_PROGRESS, D13 OPEN. Native Ready не выдан.

## Сохранность и доступные свидетельства

Требуются десять доменов на пяти границах операции. Сохранность оценивает важные
данные/ожидаемые результаты операции, а не побайтовую память всего AI.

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

Пустой домен требует подтверждения для конкретного binding. Но из этого не следует
обязанность перечислить/сериализовать каждое временное поле движка. Обычный reset
проверяется штатным переходом и наблюдаемыми инвариантами, а не старым target/path/cursor.

## Роль прежнего стенда

NativeAiCheckpoint schema 12 (архив: `docs/.local/stage-0-v07-binding-context.md`) и
NativeParameterPinsTest проверяют выбранные таймеры, переходы, flags/очереди,
delays, motion wrappers, randomized, контекст и параметры/зависимости.
Frozen Fox/Wolf_Black/Wolf_White прошли обычный возврат и два отказа add с
восстановлением выбранной памяти и равенством сериализованного baseline.

Непокрытая память Wander/MoveAway/MaintainDistance, Instruction flow/combat,
целей/векторов/очередей больше не образует список обязательных codec для приручения.
Этот инвентарь остаётся диагностикой. Если при обычном reset обнаружится конкретная
потеря жизненных/чужих данных или поздний эффект, исправляется она; точное прежнее
продолжение AI не является критерием.

Существующий source rebuild всё ещё lab-only: Frozen не доказывает нормальную
работу активного животного, корректное завершение контакта или безопасность
произвольных partial callbacks. Упрощение требования к AI само по себе не выдаёт
допуск и не отменяет права/целостность важных данных.

## Ближайший порядок

1. После принятого active сценария 0.7.7 квалифицировать vanilla wild/external
   backend и полные native subject/permission revisions, проверить реального Player
   и игровой резерв. Реестр/Before уже реализованы; допуск при неизвестном закрыт.
2. Проверить используемые каналы effects/физических импульсов/чужих timers и
   данные на active damage/death, отказах Holder/Ref add и unload/reload/crash.
3. Связать готовый чистый resolver v0.8 с долговечной сессией/предметами/знаниями,
   operationId/CAS/outbox/reconciliation 2A; не связывать допуск с одним marker.
4. Подключить игровой путь 2B и клиентскую проверку. Нормальный headless lab PASS
   не выдаёт Native Ready и не включает вид в taming автоматически.

Полные transitive descriptions всего AI и точный runtime rollback сняты с
обязательного пути. Конкретные используемые Role/rig/API и сохранность остальных
доменов всё ещё должны быть проверены на текущей 0.7.7.
