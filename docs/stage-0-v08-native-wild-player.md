# 0A: учёт обычного мирового спавна и проверка Player

**DONE 17.11.2026: ограниченный источник происхождения world population, SQLite
reload и read-only preflight настоящего Player на Hytale 0.7.7.**
Общий игровой допуск остаётся закрыт. Известное происхождение и `hasPermission=true`
не заменяют owner/controller, полную версию прав/subject, безопасный binding/reset,
возраст и согласование NPC со store. Native Ready не выдан.

## Что считается доверенным происхождением

[NativeWildOrigins](../src/main/java/dev/ifelse/zirion/genesis/control/NativeWildOrigins.java)
наблюдает штатный мировой population spawn. Ни SPAWN, ни Role ID, ни компонент
SpawnLineage/marker отдельно не дают права объявить NPC диким.

- Chunk-store observer запоминает **объект** SpawnJobData, созданный непосредственно
  WorldSpawningSystem.createRandomSpawnJob. Админские/произвольные jobs не импортируются
  только по роли или наличию такого же компонента.
- При появлении NPC проверяется непосредственный вызов NPCPlugin.spawnEntity из
  WorldSpawnJobSystems.spawn и наличие Ticking.tick в реальном стеке. Подтверждается
  та же зарегистрированная job/chunk, spawn role/config и отсутствие debug freeze.
- Семь используемых native классов проверяются по точным SHA-256. Их общий fingerprint
  входит в запись; смена неподдержанного артефакта закрывает источник.
- Запись фиксируется в SQLite вне tick. Только после commit, на executor мира,
  повторно проверяются тот же Ref/UUID lookup, birth descriptor и актуальный ticket
  представления. Затем закрытая capability публикует только provenance VANILLA_WILD.

Это свидетельство штатного пути появления, **не** подтверждение отсутствия владельца,
свободы управления или готовности ассетов/вида. Остальные источники authority не
получают из него значения UNOWNED/UNCLAIMED; внешнее покрытие остаётся UNKNOWN.
Собственные ADMIN_FIXTURE никогда не повышаются до VANILLA_WILD.

При remove/unload живое свидетельство отзывается. На LOAD доверие восстанавливается
только из существующей записи Genesis и при точном совпадении provider/world/entity,
исходной spawn role/config, native spawnInstant и source fingerprint. Старые NPC без
записи, другие пути появления, неподтверждённые данные и конфликт остаются UNKNOWN.
Новый Ref не наследует старый callback/живое свидетельство только по совпавшему UUID.
Ошибка наблюдения даёт отсутствие свидетельства и не должна срывать ванильный спавн.

## Хранение и границы

Внутренний [WildOriginRecord](../src/main/java/dev/ifelse/zirion/genesis/persistence/taming/WildOriginRecord.java)
использует envelope `genesis:wild_origin@1`, storage schema остаётся **1**.
Ключ детерминирован из полной NpcIdentity; payload повторяет эту identity и содержит
закрытый bounded binary descriptor. Параллельные одинаковые записи дают один результат,
разные birth данные не заменяют победившую запись. Неизвестный schema сохраняется
без перезаписи и блокирует зависимое чтение/публикацию.

У origin row нет NPC binding поля ledger: уникальная привязка остаётся у кандидата.
Учёт рождения не создаёт WildCandidateRecord, геном, сессию, знания игрока или питомца;
не меняет Role, HP/смерть, инвентарь, прогресс или чужие компоненты. Генетические
форматы, семь нормативных JSON и исходный GDD не менялись. Первый добровольный
осмотр Wolf_Black выполняется отдельной [игровой командой](stage-1-v07-wild-candidates.md#добровольный-осмотр-wolf_black).

Repository и его DTO — primitives доверенного server-кода. Они не являются клиентским
endpoint или защитой от произвольного Java-плагина с доступом к JVM/БД. Authority
публикует только приватный native observer после перечисленных проверок.

## Реальный Player и права

[HytaleContactAuthorization](../src/main/java/dev/ifelse/zirion/genesis/control/HytaleContactAuthorization.java)
собирает факты только в потоке мира. Проверяются:

- actor UUID и тот же подключённый PlayerRef в Universe;
- совпадение request/world, мира игрока и актуального EntityStore;
- действующий Ref, Store и UUID lookup, Player, UUIDComponent и тот же PlayerRef component;
- настоящий GamePacketHandler, связанный с этим PlayerRef, и активное соединение;
- свежий нативный `hasPermission("genesis.taming.contact")`.

Ошибки/нет данных — отказ, поддельный UUID/отсоединённый actor не становятся Player.
Deprecated Player.getPlayerRef/getPlayerConnection не используются.
В клиентском прогоне 17.11 authorization.version оставалась пустой. Текущая реализация
поддерживает [версию решения встроенного permission provider](stage-0-v08-control-authority.md#внешнее-покрытие-и-версия-прав).
Runtime resume/retry используют тот же collector и сохраняют отказ при
неизвестных правах.

Опциональный `/genesiscontactcheck` включается через `genesisCompatibilityProbe=true`
и требует `genesis.prototype.compatibility`. Игрок явно выбирает NPC прицелом в
пределах восьми блоков. Команда показывает отдельные actor/permission/origin/admission
результаты и причины в серверном журнале. Команда не начинает контакт и не делает commit/расход. Она использует обычный prepare;
при неполном первоначальном допуске Before не вызывается, как и в проверенных native
сценариях. При полном допуске prepare выполняет зарегистрированные Before-проверки.

## Проверено

`verifyDevelopment` PASS — **705 JUnit / 39 Python валидатора / 25 reference**,
без ошибок/пропусков. Профильные проверки покрывают отсутствие автоматического
NPC binding/генерации, конкуренцию одинаковых/конфликтующих births, reopen,
неизменность candidate genome/replay и session progress, неизвестный envelope,
закрытый/диагностический publisher, отзыв живого свидетельства и отсутствие actor/неверный поток.

На изолированном сервере **0.7.7** с настоящим подключённым клиентом:

- зарегистрированы три обычных world-population рождения через наблюдённые native jobs;
- после штатного restart и повторного входа два ранее учтённых UUID подтвердили
  ledger_reload с совпавшими birth данными; это не переопределение всех старых NPC;
- реальный Player дал actor=PASS, право прошло BLOCKED → PASS → BLOCKED при штатной
  выдаче/отзыве только `genesis.taming.contact`. Прицел был на прежнем лабораторном
  NPC: его происхождение осталось UNKNOWN, fixture не был объявлен обычным диким;
- общий admission был DENIED на всех трёх этапах, включая разрешённое native право:
  authorization revision и другие обязательные данные остались неизвестными;
- оба запуска закрыли SQLite с CLOSED/drained=true и exit 0. Стенд остановлен,
  временные разрешения отозваны, настройки стенда возвращены без отката времени мира.

Логи, миры и БД находятся в игнорируемом run/. В Git нет UUID, стенограммы входа
или credentials. Зашифрованная авторизация стенда сохранена в run/genesis-lifecycle-077-lab/auth.enc
с явного разрешения пользователя для следующих запусков; файл имеет права 0600,
не входит в Git и не выводится в журналы. Исходный run/auth.enc не переписывался.
Штатный browser login сохранил обновляемые credentials непосредственно в стенде;
старые копии не подменяют этот файл. Два последовательных запуска без копирования дали OAUTH_STORE success и
Session/Identity Token Present через auth status; оба завершились штатно. Для клиентской проверки сервер должен быть авторизован: offline в 0.7.7 не допускает
обычный multiplayer. Перед новой просьбой авторизоваться проверить auth status и
уже настроенное серверное хранилище credentials.

Далее нужны квалифицированное внешнее покрытие, версия native subject, источники
начального возраста и тревоги, игровой binding/reset и ресурсы/ECS-store commit.
Наблюдённый source не квалифицирует все способы спавна или все 12 видов для приручения.
[План](implementation-plan.md), [общая authority](stage-0-v08-control-authority.md).
