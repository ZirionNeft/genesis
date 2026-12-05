# Этап 1: воспроизводимая попытка и наследование v0.7

Дата: **25.10.2026**. Реализована интеграция снимков конфигурации, графа,
генома v2, GenerationSeed и генетического потенциала до этапа мутаций.
Этап 1 IN_PROGRESS. Исходный GDD/JSON и игровые ассеты не менялись;
сервер/клиент не запускались.

## Граница результата

[BreedingWorkflow](../src/main/java/dev/ifelse/zirion/genesis/core/breeding/v2/BreedingWorkflow.java)
— чистое Core-вычисление с тремя результатами:

- `Rejected(reason)` — отказ до любого RNG, без расхода попытки;
- `Failed` — неудачный attempt draw, без расчёта ребёнка;
- `AwaitingMutation` — унаследованный кандидат, который **ещё обязан пройти
  этап мутаций**; это не готовая Искра, blueprint для воплощения или commit.

Кандидат содержит исходный унаследованный геном, историческую форму,
генетический потенциал до мутации, прямые ссылки на родителей в PedigreeEntry
и отдельные mutation/cosmetic seed. Он не сообщает «мутаций нет» по умолчанию.
После будущей мутации потенциал нужно вычислить заново по итоговому геному.
Успешный draw не создаёт NPC, предмет, запись store или событие.

## Снимок операции и повтор

[BreedingContext](../src/main/java/dev/ifelse/zirion/genesis/core/breeding/v2/BreedingContext.java)
хранит полный immutable ServerConfig, CatalogBundle и config revision.
`ConfigurationRuntime.Snapshot.breedingContext()` передаёт удержанный снимок
в чистое ядро без импорта адаптера `config` из Core. Получать его нужно один
раз при начале операции; текущий active snapshot после reload его не заменяет.

Replay включает:

- версии workflow/seed scheme и ID алгоритмов RNG/наследования;
- operationId/offspringId, упорядоченные полные снимки родителей, их UUID,
  исторические идентичности с graph fingerprint и геномы со schema fingerprint;
- seed, readiness/environment, режим, score и проверенное число успехов группы;
- исходный context со всеми настройками/каталогами и обязательные зависимости.

Revision — диагностический номер, а не замена полному config. Результат удерживает
точные gene/expression/graph/morphology/content ссылки через каталог/потенциал.
Повтор создаёт свежие локальные RNG; неизвестный алгоритм даёт отказ без fallback.

Это **контекст в памяти**, не сериализатор журнала и не новый GEN1.
Durable сохранение исходов/снимков, CAS и возврат уже сохранённого результата по
operationId ещё нужны в 2A. Повторное вычисление само по себе не предотвращает
повторную выдачу награды. Для полного этапа мутаций дополнительно потребуется
зафиксированный исследовательский контекст игрока/группы, включая условия гарантии.

## Порядок вычисления

1. Проверить включённое разведение, разные UUID родителей и отдельный offspringId.
2. Отклонить любые extension payload/обязательные зависимости: их наследование
   пока не поддержано. Bytes остаются неизменными, включая optional cosmetic.
3. Проверить семейство, оба полных генома, исторические ссылки и включение
   генетической поддержки в исторические корни. Найти явную пару графа.
4. Проверить environment в границах config, доступность manual/auto и порог
   открытия auto. При выключенной manual mini-game auto доступен сразу,
   если сам auto включён. Отказы завершаются до первого draw.
5. Вычислить вероятность и cooldown по удержанному config, сделать один attempt
   draw, включая вероятность ноль. При неудаче остановиться до inheritance RNG.
6. При успехе наследовать по одной копии каждого гена от A и B, определить
   историческую/effective форму, исходный потенциал и прямые ссылки родителей.
   Вернуть `AwaitingMutation` с независимыми seed следующего этапа.

Вход readiness — нормированный коэффициент [0,1]. Источники readiness/environment,
возраст, controller/права, исходный NPC, резервы, cooldown-state и Before/After
проверяет будущий серверный слой. Число успехов и score также должны приходить
из авторитетного состояния; методы Core не аутентифицируют вызывающий код.
Проверки и дополнительные штрафы по степени родства отсутствуют; сведения
об отсутствии/наличии дальних предков не являются условием наследования.

## Вероятность, мини-игра и RNG

C выбирается по равенству **исторических form ID**: это формы пары graph v1.
EffectiveSignatureForm предназначен для генетического проявления/пассивов и
не подменяет исторический ID в этом сравнении. Все балансные значения C, cap,
environment, thresholds и cooldown берутся из Server Config. Коэффициенты
формулы `Qmanual = 0.90 + 0.25 × score/100` и `Qauto=1` заданы GDD §6.

Арифметика вероятности/cooldown — BigDecimal без промежуточного округления.
Score на пороге уменьшает cooldown и при уже достигнутом cap; minimum cooldown
применяется после уменьшения. Quote возвращается при успехе и неудаче;
его фактическое применение/фиксация относится к игровому workflow 2B.

Для сравнения сохраняется **точное бинарное** значение `nextDouble` как n/2^53,
без перевода вероятности в приближённый double. Успех только при draw < P;
равенство даёт неудачу. Это часть нового алгоритма повторения и проверяется
независимым Python Fraction. Смена score/режима меняет вероятность и cooldown,
но не inheritance stream или mutation/cosmetic seed.

Внутренний workflow: `genesis:breeding_inheritance_workflow`, версия 2.
Повторно используется нейтральный `GenerationSeed` scheme 1 и его неизменяемый
SHA-256/GENS-контракт; RNG — Java Random LCG48, наследование — namespaced gene-ID
order v2. Существующая метка frailty оставлена для исторического прототипа;
новый workflow её не вызывает. Это не поддержка генетической v1 или старого GEN1.

## Кодек GenerationSeed (GENS)

`GenerationSeed.SCHEME_VERSION=1`, алгоритм `genesis:generation_sha256_v1`.
Байтовый codec — ровно 16 байт, big-endian: magic ASCII `GENS` (hex `47454e53`),
scheme version i32 `1`, generation seed i64 (все 64 бита, включая знак).
Другие magic/версии, усечённые и дополнительные байты отклоняются; формат не
имеет альтернативных представлений одного seed.

Получение потока: `digest = SHA-256(ASCII("genesis:rng\0") || encode(generationSeed) || ASCII(label))`,
`streamSeed = signed_big_endian_i64(digest[0:8])`. Метки фиксированы и не зависят
от enum ordinal, Java hashCode, порядка регистрации и расхода других потоков:

| label | Потребитель |
| --- | --- |
| `attempt` | Новый `java.util.Random(streamSeed)`, один `nextDouble()` |
| `inheritance` | `SeededAlleleRandom`, алгоритм наследования |
| `mutation` | `SeededMutationRandom`, алгоритм мутации |
| `frailty` | Только исторический прототип v1; новый workflow метку не вызывает |
| `cosmetic` | Сам i64 streamSeed сохраняется как cosmetic seed |

Java Random использует 48-битное состояние; SHA-256 учитывает все 64 бита
исходного seed до создания каждого RNG. Повтор расчёта создаёт новые локальные
RNG от тех же seed. Изменение алгоритма/меток/байтов требует новой версии без
тихого fallback. Независимые Python-векторы (struct/hashlib/LCG):
[generation-seed-v1-vector.properties](../src/test/resources/generation-seed-v1-vector.properties),
генератор [generation_seed_vector.py](../src/test/python/generation_seed_vector.py).

## Проверки и следующие шаги

25.10.2026: `build verifyPluginJar testGddCatalogValidator verifyGddCatalogs`
BUILD SUCCESSFUL. Java test выполнен: **261 тест**, 0 failures/errors/skipped;
34 Python-теста валидатора PASS, нормативные каталоги valid=true.

[17 новых тестов workflow](../src/test/java/dev/ifelse/zirion/genesis/core/breeding/v2/BreedingWorkflowTest.java)
и один тест runtime context проверяют все 112 пар и расход 52/54/56 выборов,
изолированность параллельных/перемежающихся расчётов, повтор после reload,
отказы до RNG, нулевую вероятность/границы draw, режимы/auto unlock,
точную формулу, cooldown при cap и независимость наследования от мини-игры.

[Независимый Python struct/SHA-256/LCG48/Fraction](../src/test/python/v2_breeding_workflow_vectors.py)
воспроизводит [28 полных векторов](../src/test/resources/breeding-v2-vectors.json):
четыре семейства, одинаковые/разные исторические формы, signed i64 границы
и различие верхних битов seed. Векторы включают 24 унаследованных кандидата
и четыре неудачи. Проверяются полный геном, attempt bits и отдельные seed;
повторная генерация совпала с зафиксированным JSON.

Следующим пакетом 25.10 [21 мутация и исследовательский snapshot/гарантия](stage-1-v07-mutations.md)
подключены отдельным BreedingMutationWorkflow. AwaitingMutation сохраняет
прежнюю промежуточную семантику. Генератор диких кандидатов, ролевые пассивы,
GEN1 и durable операции/реальный игровой цикл остаются задачами плана.
