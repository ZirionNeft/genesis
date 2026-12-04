# Этап 1: чистый resolver приручения v0.8

**DONE 15.11.2026** для сигналов/ходов/авто-выбора/прерывания по §15 GDD и
Gameplay Rules. Общий этап 1 и интеграционный этап 0A остаются IN_PROGRESS.
Исходные GDD/JSON, NPC и игровые ассеты не изменены.

## Определения и snapshot

[Типизированные TamingRules](../src/main/java/dev/ifelse/zirion/genesis/core/taming/TamingRules.java)
входят в `GameplayRules`/`CatalogBundle`. Loader читает шесть действий, их
cue bands/delta, семейные колоды, repetition factors, дистанции, минимальное
разнообразие действий и retry cooldown из закреплённого JSON. Пороги wary/calm
и touch извлекаются из ограниченной поддержанной грамматики `cueDraw` и
`successConditions`; произвольный текст не исполняется. Неизвестные поля/actions/
cues, неверные условия, перекрытые bands, некорректные диапазоны/факторы и
изменённые алгоритмы отклоняются структурированной ошибкой даже после rehash.

[Snapshot.tamingResolver(genome, contactSeed)](../src/main/java/dev/ifelse/zirion/genesis/config/ConfigurationRuntime.java)
валидирует полный геном по family schema и получает `fearGainScale` из точной
TEMPER pairRule закреплённых Expression Rules. Удержанный Context содержит
алгоритм `genesis:taming_resolver@1`, rules reference/hash, config revision,
policy/definitions, семейство, seed и scale. Reload не меняет старый Context;
чужой Context в State отклоняется. `new TamingResolver(context)` воспроизводит
предложения с удержанным доверенным снимком. Сериализация/архив снимков — этап 2A.

Context/State — внутренние данные, содержащие приватный genetic scale и seed.
Их нельзя отдавать клиенту как публичный паспорт или скрытое поле UI.

## Ход и результат

[Resolver](../src/main/java/dev/ifelse/zirion/genesis/core/taming/TamingResolver.java)
вычисляет сигнал сам: fear overrides → trust override → первые unsigned big-endian
32 бита SHA-256 от UTF-8 `contactSeed + ":tameCue:" + turnIndex`, modulo семейной
колоды. Клиентский запрос сообщает action и ожидаемые turn/cue; устаревшие значения
отклоняются, клиент не задаёт результат или RNG.

Доверенный адаптер передаёт Facts: права/Before*, завершённое наблюдение, явное
согласие на контакт, доступность того же живого кандидата, доступность животного,
дистанцию, число подходящих кормовых предметов и состояние touching. Это входные
доказательства внешнего слоя: resolver сам не проверяет ownership/ECS/inventory.
Отсутствие компонента не является основанием выставить разрешающий факт.

- `Rejected` сохраняет State, не предлагает расход хода/корма. Проверяются режим,
  terminal state, stale turn/cue, права/наблюдение/согласие, доступность, дистанция,
  наличие подходящего корма, паника для play и touching для approach.
- `Turn` — неизменяемое предложение before/after, cue/action/band, фактические
  изменения шкал и цена корма. Положительное доверие умножается на repetition
  factor; только положительная тревога — на TEMPER; округление HALF_UP, clamp
  0..100. Принятый ход увеличивает счётчик, включая плохой выбор. Раннее touch
  в пределах дистанции — mismatch. Принятый offer_food стоит одну порцию даже
  при mismatch или исчерпанном положительном repetition gain.
- `SUCCEEDED` требует trust threshold, fear строго ниже critical и минимум разных
  действий. Успех на последнем ходе допустим; иначе fear failure/turn-limit failure.
  Резолвер получает предел ходов из политики сессии. Для новых попыток в игре
  предел лисицы — 8, чёрного волка — 6
  ([расхождение с §15](gdd-v0.7-reconciliation.md#отклонение-от-15-число-ходов-и-подача-корма)).
  Новая попытка известного кандидата использует актуальную политику. Повторное
  присоединение и retry того же игрока после прерывания используют политику
  сохранённой сессии.
  Terminal state не принимает последующие ходы. Этот успех — предложение для
  `adopt`, а не присвоение NPC или создание creatureId.
- `Interrupted` сохраняет исходные fear/counters/context и предлагает
  `max(initialTrust, initialTrust + floor((trust-initialTrust)*retention))` и retry
  cooldown. При завершённой неудаче Turn также сообщает retry cooldown.

[SQLite-сохранение кандидата/сессии](stage-2a-candidate-taming-storage.md) реализовано:
State/Context/seed/retained trust/deadline восстанавливаются после перезапуска процесса.

Кривая постепенного охлаждения тревоги нормативно не задана. Resolver не лечит
животное, не стирает страх и не назначает серверные часы. Долговечные deadlines сохранены;
[resume](stage-2a-taming-resume.md) и [retry INTERRUPTED](stage-2a-taming-retry.md)
с сохранёнными candidate/seed/trust реализованы в 2A. Retry принимает авторитетный
текущий fear; native источник/охлаждение и игровой контакт ещё требуют 0A/2B.

## Авто и ускоренный интерфейс

`automaticStep` доступен при отключённой мини-игре. Он просматривает только
допустимые ходы через тот же `turn`, оценивает фактические delta после всех
модификаторов/clamp и выбирает максимум `ΔT - max(ΔF,0) + 0.5*max(-ΔF,0)`.
При равенстве используется лексикографический action ID. Удвоенный целочисленный
score исключает неточные сравнения. `NO_VALID_ACTION` не тратит ход.

Это один шаг: адаптер заново проверяет факты, резервирует корм и коммитит каждый
результат, прежде чем рассчитывать следующий. Исчерпанный корм не доступен снова.
Лимит общего числа ходов и terminal state остаются обычными. Quick UI только
проверяет серверный species-success count по config; он не даёт авто-победу.

Ручной пример `example-170` воспроизводит 100/4 за food → play → voice → touch.
Автомат на том же seed выбирает food → play → voice → approach и даёт **100/2**:
на последнем ходе trust уже упирается в cap, approach получает лучший actual score.
Это следует из нормативной формулы авто-выбора, ручной пример не меняется.

## Проверка и граница готовности

`verifyDevelopment` PASS 15.11.2026: **581 JUnit / 39 Python валидатора /
25 reference**, без ошибок/пропусков. [Тесты resolver](../src/test/java/dev/ifelse/zirion/genesis/core/taming/TamingResolverTest.java)
проверяют пример/сигналы/пороги, food/mismatch, TEMPER, repetition/clamp,
дистанции/панику, stale/terminal/rights guards, шестой ход/разнообразие действий,
interruption floor, авто-score/tie/no-food/no-action, quick и config snapshots.
Loader проверен на rehashed ошибочных определениях и чтении эффектов из source.

[1512 независимых векторов](../src/test/resources/taming-v08-vectors.json)
сверяют четыре семейства, три TEMPER, семь trust/fear состояний, шесть действий и
три repetition count с исходным Python reference. [Генератор](../src/test/python/v08_taming_vectors.py)
использует нормативные reference cue/turn и fear scale из Expression Rules.

Сервер/клиент не запускались. Реальные permissions/Before*, привязка candidate/NPC,
явный старт контакта/фокус на игроке, безопасный reset, item bindings/debit, CAS и
operationId deduplication, долговечные записи и UI ещё TODO. Повтор вычисления
того же State/Request даёт то же предложение; однократный commit обеспечивает store.
