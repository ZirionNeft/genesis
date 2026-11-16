# 0A: доверенные источники и допуск перед контактом

**16.11.2026, Hytale 0.7.7: реестр, orchestration и проверки отказов DONE;
игровые backend-ы IN_PROGRESS, D13 OPEN.** GDD/нормативные JSON не изменены.
Это внутренний серверный контракт, без принятия NPC, списания корма или записи питомца.

## Источники истины

[NpcAuthority](../src/main/java/dev/ifelse/zirion/genesis/core/control/NpcAuthority.java)
разделяет provenance, ownership и primary controller. Только выданный при setup
`Publisher` может публиковать данные своего source ID и своих доменов. После freeze
нельзя добавить источник; constructors Publisher/Snapshot закрыты. Переданные игроком
флаги/ID, Role/marker/checksum, отсутствие компонентов и reservation=false
не создают доверенных записей. Это граница внутри плагина, не изоляция от произвольного
Java-кода другого серверного плагина.

Источники задаются до freeze, включая обязательные, но пока недоступные. Для каждого
домена нужны явные данные всех его источников. UNOWNED/UNCLAIMED означает подтверждённое
отсутствие требования **в пространстве данного источника**; чужой известный owner
всё равно запрещает контакт. Отсутствующая запись/домен или отключённый источник
даёт UNKNOWN. Несогласованные владельцы/provenance дают CONFLICT; несколько разных
controller отклоняет policy. Нет выбора последнего записавшего источника.

Каждый субъект привязан к provider/world/entity UUID. Изменение observation,
withdraw/revoke меняет CAS revision; равная повторная публикация её не меняет.
История известного происхождения сохраняется при withdraw и временной неопределённости:
ADMIN/IMPORTED/EXTERNAL нельзя затем переобъявить VANILLA_WILD. UNKNOWN/CONFLICT
снимают прежнее положительное подтверждение. Отзыв capability запрещает позднюю запись.
Снимки immutable, проверяются их issuer, epoch и revision; ABA controller/owner
обнаруживается даже при возвращении к тем же видимым значениям. Осмотр не создаёт
записей и не меняет ревизии. Close/restart инвалидирует старые снимки и capabilities.

Реестр пока **in-memory**, без IO на tick. [SQLite ledger](stage-2a-sqlite-ledger.md)
реализован отдельно; его наличие не сохраняет и не квалифицирует эти authority facts автоматически. Он не является durable ledger, claim/lease
или заменой сохранений 2A. Ревизия метаданных не выдаётся за ревизию всего NPC:
`Conditions.subjectVersion`, версия прав и версия конфигурации учитываются отдельно.

## Подключение к Hytale

[NpcControlRuntime](../src/main/java/dev/ifelse/zirion/genesis/control/NpcControlRuntime.java)
принадлежит экземпляру плагина; root/publisher handles не публикуются через static API.
Read-only inspect доступен без мутации. Создатель **новых** изолированных fixture
получает ограниченный observer: только ADMIN_FIXTURE и два фиксированных диагностических
controller. После фактического RefAdded смена роли обновляет controller/revision.
Observer не умеет утверждать wild, назначать игрока или освобождать внешние права.
Ранее сохранённые fixture/marker при restart не импортируются как доверенные записи.

| Источник runtime | Что подтверждено | Что остаётся неизвестным |
| --- | --- | --- |
| `genesis:creation_ledger` | Синхронный собственный diagnostic creation hook → ADMIN_FIXTURE | Происхождение произвольного ванильного NPC, импорт/reload из durable ledger |
| `genesis:control_ledger` | Свой controller созданного fixture и его контактная роль; отсутствие своего игрового owner | Чужие owner/controller и игровой lease |
| `genesis:external_control_review` | Обязательный домен покрытия зарегистрирован | Backend не квалифицирован, публикаций нет → глобальные ownership/coverage UNKNOWN |
| Hytale actor/permission | Подключённый PlayerRef, совпадение actor UUID/World/Store/Player/UUIDComponent и реальный `hasPermission("genesis.taming.contact")` | Полная ревизия всех permission providers |

Bytecode/API исследован на 0.7.4; затронутые классы совпали на
[0.7.7](hytale-0.7.7.md), сборка и серверный отказ повторены. Вывод: общая система владельцев/контроллеров
животных не подтверждена; PermissionHolder действительно предоставляет hasPermission.
PermissionsModule разрешает заменять providers; события изменения user/group permissions
не покрывают все замены/внутренние изменения providers. Поэтому
[HytaleContactAuthorization](../src/main/java/dev/ifelse/zirion/genesis/control/HytaleContactAuthorization.java)
оставляет authorization version пустой. Реальное true от hasPermission само по себе
не даёт игрового допуска. Полная native subject revision также не квалифицирована.
Timestamp, счётчик чтений и revision реестра не подставляются вместо неё.

Native collector в потоке мира перечитывает UUID lookup, живого NPC/HP/death/Frozen,
reservation, конфигурацию и actor. Binding/Restoration Ready, начальный возраст
и durable commit остаются UNKNOWN. Осмотр произвольного NPC не делает его свободным;
исключение ошибки сборщика тоже даёт отказ. Диагностический console entry остаётся
отдельным opt-in стендом только для собственных новых fixture, без вымышленного игрока.

## Проверки перед контактом

[ContactAdmission](../src/main/java/dev/ifelse/zirion/genesis/control/ContactAdmission.java)
сначала проверяет issuer/current authority, точный Request/subject, config revision,
`taming.enabled` и все условия WildAdoptionPolicy. Неизвестные данные отклоняются
до вызова внешних проверок. Caller-supplied Before=PASS игнорируется.

[BeforeContactChecks](../src/main/java/dev/ifelse/zirion/genesis/control/BeforeContactChecks.java)
— замороженный реестр необязательных серверных checks с уникальными namespaced ID.
Проверки получают immutable Request, выполняются вне tick; false, throw, null,
ошибка future, незамороженный реестр и общий timeout дают отказ. Поздний результат
не меняет отказ и не запускает следующие checks. Уже исполняемый чужой callback
принудительно не останавливается. Budget задаёт сервер; баланс GDD не дублируется.
В текущем runtime дополнительных интеграционных listeners нет; базовые native/policy
проверки выполняются независимо от пустого frozen реестра.

После Before сборщик возвращается executor-ом в поток мира и перечитывает весь Frame.
Изменение subject/authority/owner/controller/прав/config/условий запрещает продолжение.
`Passed` имеет закрытый constructor и сохраняет baseline; revalidate снова запускает
Before и перечитывание. Passed не bearer-token, не разрешение отложенной мутации:
будущему coordinator нужны финальная проверка непосредственно перед изменением,
CAS/lease, operationId/outbox и reconciliation. ECS и store не одна транзакция.

## Проверки и границы приёмки

`verifyDevelopment` PASS: **626 JUnit / 39 Python валидатора / 25 reference**,
без ошибок/пропусков; упаковка JAR и каталогов PASS. Новые 26 JUnit проверяют
неполное покрытие, capability scope/freeze/revoke, immutable provenance, неизвестность,
конфликты/ABA/epoch, конкурентный CAS, реальные границы registry lifecycle,
ошибки/таймауты Before, подмену actor/scope, смену прав/config и возврат на world executor.
Положительный admission в JUnit использует явно синтетические полные источники,
а не объявляет native путь квалифицированным.

Живой изолированный сервер 0.7.7: новые active Fox/Wolf_Black/Wolf_White проходят
source → контакт → reset на том же существе с сохранностью проверенных данных.
Для каждого профиля provenance остаётся ADMIN_FIXTURE, controller меняется
fixture → contact → fixture, metadata revision — 2 → 3 → 4. Ownership/coverage
остаются UNKNOWN из-за отсутствующего внешнего backend; read-only admission
выдаёт отказ, в том числе ORIGIN_NOT_WILD, OWNER_UNKNOWN, CONTROLLER_UNKNOWN,
NPC_REVISION_UNVERIFIED. [Технический сценарий](stage-0-v08-active-contact-reset.md)
не выдаёт Native Ready; настоящий Player/положительные права и внешний мод этим не проверены.
Логи, worlds, UUID и исследования bytecode остаются в игнорируемом `run/`.

Далее: квалифицировать создание/reload vanilla wild и внешнее покрытие либо явно
ограниченную доказуемую политику совместимости; получить полные версии subject/прав,
проверить настоящий Player, damage/death/отказы и подключить durable ledger/lease.
До этого игровой контакт закрыт. Незнакомые данные, неподдержанный вид и отключённая
интеграция не превращаются в разрешение.
